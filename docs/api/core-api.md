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

- Base URLs: `routevpnApiBaseUrl` in `gradle.properties` (`https://api.routevpn.net`,
  `https://api.rtlbd.com`, `https://cdn-rv.imzami.com`), all of them the same Core; see
  [API domains](#api-domains). The app appends `/api/v1/` (`ApiClientFactory.apiUrl`). HTTPS only; plain HTTP only to `localhost` /
  `127.0.0.1` in tests.
- The API hostnames are behind Cloudflare and serves only `/api/` and `/healthz`; the admin API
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
- Retries: OkHttp's own retry is off (`retryOnConnectionFailure(false)`), so no `POST` is ever
  sent twice. What may be sent again is up to `ApiHostInterceptor` (next section), within the 40 s
  call timeout. The pool is also dropped when the network changes and when the RouteVPN
  tunnel goes up or down (`AccountContainer.dropApiConnections`, from `Application`): a
  connection opened on the previous network would otherwise fail the next request, which the
  screens showed as "No internet connection" although the phone was online.

## API domains

A network may block a domain of the API. The app knows several (Core ADR-0063) and moves on by
itself: `account/api/ApiHosts` (which ones, in what order) and `ApiHostInterceptor` (when).

- **List:** `api.hosts` of `GET app/config`, in the Core's order, then the built-in domains it does
  not name. The Core can add and reorder, never remove a built-in one. Kept in the `app_info`
  DataStore, also after sign-out. A block that is missing, null or without a valid name changes
  nothing. A build with one address in `routevpnApiBaseUrl` (staging) or with certificate pins uses
  its built-in ones only.
- **Order:** the domain that answered last, the rest in list order, those that failed within 10
  minutes last. The main one (the first) gets another try after an hour.
- **Next domain** when one has no address, no connection within 5 s, no TLS handshake (6 s of
  silence) or another name's certificate. A request other than `GET` moves on only while it was
  not sent; once it was, the failure is the caller's. A `GET` that lost its connection goes to the
  same domain once more, then to the next. Any other HTTP
  answer, `4xx` and `5xx` too, is the answer, except Cloudflare's own for a domain that does not
  lead to the Core: 521, 523, 525, 526, 530 and redirects (never followed). The Core has not seen
  such a request, so every request moves on.
- **All failed:** `ApiDns` asks 1.1.1.1, 8.8.8.8 and 9.9.9.9 over DNS over HTTPS (for the API's names
  only). Domains with other addresses than the phone's DNS gave get one more try.
- **No internet:** a domain counts as failed only once another one answered, so nothing changes.
- **Logs** name a domain by its number only.
- With split tunnelling "only selected apps", RouteVPN itself uses the VPN too
  (`DnsRules.withOwnApp`), so its calls work through the tunnel where the domains are blocked.

## Sessions

| Call | Answer | App |
|---|---|---|
| `POST auth/login {email, password}` | `200 {mfa_required, tokens?}` | `mfa_required: true` (staff accounts with two-factor authentication) is refused on the phone: `app_two_factor_account`. |
| `POST auth/refresh {refresh_token}` | `200 {data: TokenPair}` | `SessionManager` refreshes once on a `401` and repeats the request. Only `400 invalid_token` in the Core's error envelope ends the session; see below. |
| `POST auth/logout` (no body, access token) | `204` | Revokes this session only. |
| `GET profile` | `{id, kind, email, email_verified, card_last4, display_name, …}` | `kind` is `email` or `card`; a card account's `email` is a placeholder and is not shown. |
| `PATCH profile {display_name}` | `200` profile | Sets the name typed at registration once the account is confirmed. |

The access token lives in memory only; the refresh token is stored encrypted
(`DataStoreTokenStore`, Android Keystore key). The `TokenPair` carries no user, so after every
sign-in the app reads `GET profile` with the new access token before it saves the session.

### When the refresh fails

The user stays signed in unless the Core itself refuses the refresh token:

| Answer to `POST auth/refresh` | App |
|---|---|
| `400` with the Core's error envelope and `invalid_token` | The session is over: tokens and stored session are removed, login opens, a running VPN is left alone. The Core answers every dead token this way (expired, revoked, reused, account suspended). |
| Any other answer (other `4xx`, `429`, `5xx`, an HTML page of a proxy, firewall or hotspot, `200` without a usable body) | The session and the stored refresh token are kept. |
| No answer (offline, timeout, connection lost) | The same. |

- A request that has no access token yet (after an app restart) is not sent when the refresh fails:
  it ends with `SessionRefreshException`, which `apiCall` turns into `NetworkError` (no answer) or
  `UnexpectedResponse` without a status (any answer), both with "Retry". `ApiHostInterceptor` does
  not repeat it. A request that was sent and got a `401` ends with that `401`; the screens show it
  as a passing problem while the session exists (`ConnectErrorRouting.shown`).
- A refresh that failed counts for every request sent before it failed: they do not refresh again
  one after the other. The next new request tries the same refresh token again. This matters when
  only the answer was lost: the Core has then used up the token and accepts it again only while the
  token that replaced it was never used (an older Core refuses it, and the session ends).
- After a `429`, or a `503` with `Retry-After`, there is no other refresh before that time (at most
  60 s; 5 s after a `429` without it): requests in between fail at once in the same way. The Core
  allows 60 refreshes a minute per address, and many phones share one behind a mobile network. A
  new sign-in is not held back, and other failures hold back nothing.
- A request with its own `Authorization` (`GET profile` right after a sign-in answer) is never
  repeated with the token of a session that is still on the phone; its `401` fails the sign-in.
- The refresh uses the same client settings (pins, timeouts) but always a new connection
  (`ApiClientFactory.refreshClient`): a network or VPN change leaves dead pooled connections, on
  which the answer would be lost.
- Every write of the stored session takes the state at that moment, one write at a time, so the disk
  always ends with the current refresh token, and nothing brings back a session that has ended. A
  write that failed is made up for before the next refresh, or with the next change of the session.

### When the stored session cannot be read

The Android Keystore can fail for a moment (busy, service restarting). `SealedValues`, which reads
the stored session and the device key, tells two cases apart:

| What happened | App |
|---|---|
| Lost for good: damaged value, other scheme, `AEADBadTagException`, `KeyPermanentlyInvalidatedException`, `UnrecoverableKeyException` without a cause, no such key at all three tries | The value is deleted: signed out, or a new device key. |
| Anything else (`ProviderException`, `KeyStoreException`, other Keystore errors, `UnrecoverableKeyException` with a cause, `IOException`) | Three tries within about a second, then `SecretUnavailableException`. Nothing is deleted, replaced or registered. |

`UnrecoverableKeyException` is split because `AndroidKeyStoreProvider` wraps every other Keystore
error in it, with the `KeyStoreException` as cause. "No such key" needs three tries because Android 6
to 11 also say it while the Keystore service is not running. Only sealing makes a Keystore key.

A key that is damaged for good can still be reported like a passing error. Log-out and account
deletion therefore delete the Keystore key once nothing sealed with it is stored
(`SealedValues.forgetKeyIfUnused`), and the next sign-in makes a new one.

While the session cannot be read, the state stays `SessionState.Unknown`. The app opens the VPN
screen, not the login, with the general error and Retry; Retry, coming back to the screen, Connect,
the menu and Devices all read the session again before their request (`whenSignedIn`). If it never
becomes readable, "Log out" in the menu forgets it on this phone and opens the login (the Core is not
told, there is no token). A sign-in in that state replaces the stored session. A device key that
cannot be read fails the connect with the same error and Retry.

## Login (two steps)

Step 1 takes an e-mail address or a 12-digit card number.

- E-mail: `POST auth/identify {email}` → `{exists, email_verified}`.
  - `exists` and confirmed: password step, then `auth/login`.
  - `exists`, not confirmed: code step (`auth/resend-code {email, purpose: "verify_email"}`
    sends a code).
  - not `exists`: registration. "Sign up" on step 1 opens the same form with an empty address.
- Card number: checked on the phone first (12 digits, Damm check digit, the same algorithm as
  the Core's `internal/cards/number.go`), then `POST cards/activate` (below).

Registration and codes:

| Call | Answer | App |
|---|---|---|
| `POST auth/register {email, password}` | always `202` | The Core answers the same whether or not the address has an account, but e-mails a code only for a new one. An address step 1 has not checked (typed after "Sign up", or changed on the form) therefore goes through `auth/identify` first: confirmed opens the password step with a notice, not confirmed asks for a code with `auth/resend-code`. The name is kept on the phone and sent with `PATCH profile` after the code. |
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
  signs its account in again (`rebound`, for example on a new phone). The account keeps its other
  devices, as many as the plan allows (Core ADR-0031, amendment of 2026-12-18); at the limit the card
  signs in with `device: null`. A card whose time has run out still signs in, with
  `device: null` and `subscription: null`: the app shows the account as expired.
- `device` is optional. The app leaves it out when the phone may still have a device from an
  earlier session ("Signing in again" below), because that device may be this account's: a new key
  would register the phone a second time, and the old key would fail the whole call (`409 conflict`).
  The phone is then found or registered as after an e-mail sign-in. It is also left out when no key
  can be stored at that moment. The public key is stored before the call, so after a lost
  answer the next sign-in finds the device the same way.
- Errors: `422 invalid_card`; `409 card_in_use` (the card was redeemed by an e-mail account: sign
  in to that account instead); `429 rate_limited`.
- `POST cards/redeem {code}` adds a card's time to the signed-in account. The repository method
  exists (`AccountRepository.redeemCard`); the app has no screen for it yet.

## Subscription

- `GET subscriptions/current` → the active or suspended subscription with `devices_used`, or
  `data: null`.
- With `null`, `GET subscriptions?limit=1` → the newest one (also expired), shown as expired; an
  empty list means the account never had one.
- The last answer is stored for the signed-in account (`AccountSnapshotStore`, below) and shown
  at once on the VPN screen and in the menu, also offline. A stored plan whose end date has passed
  on the phone's clock is shown as ended (`StoredPlan`). It is display only: a stored "ended"
  plan never disables Connect; only the Core's `subscription_required` does.

### Stored copies for the screens

`account/store/AccountSnapshotStore` (own DataStore `account_snapshot`, one versioned JSON value)
keeps, for one account id: the last plan (`GET subscriptions/current`), the last region list
(`GET vpn/servers`) and the server of the config the tunnel was given last (Core connect or local
switch). The screens show it first and then load from the Core; while something is shown, a
failed refresh stays quiet (no error banner) and is tried again when the screen comes back or the
tunnel connects (Always-on lockdown lets the API through only then). It holds no secret (plan
name, end date, device counts, region and country codes, city names), is read only for the
signed-in account, and is cleared on sign-in, sign-out and account deletion. The profile (name,
e-mail) is stored with the session (`SessionManager`) and refreshed quietly when the menu opens
(`GET profile`).

## This phone as a Core device

The phone makes its own AmneziaWG key pair (`DeviceKeyStore`, private key sealed with an Android
Keystore key) and registers only the public key. The private key never leaves the phone; the
Core's config has no `PrivateKey` line and the app adds it (`RouteConfig`). This is the Core's
client-generated key mode (ADR-0007); the Core's server-generated keys (ADR-0034) are for the
dashboard and are not used by the app.

The phone registers right after sign-in when there is an active plan ("Prepare at sign-in" below),
else at the first connect (`AccountRepository.ensureDevice`):

1. If a Core device id is stored (`DataStoreCoreDeviceStore`) and its public key is the current
   one, it is used.
2. Otherwise the app makes a **new** key pair (the Core never accepts a public key twice, not
   even after the device is removed) and calls
   `POST devices {name, platform: "android", app_version, public_key}` → `201 Device`, then
   stores the id with the key.
3. If the answer of an earlier `POST devices` never arrived (connection lost, `5xx`, app killed),
   the Core may hold a device nobody knows. The app stores the public key before it sends
   (`registering_public_key`) and keeps the key pair until a definite answer. The next try first
   looks for its own `public_key` in `GET devices` and takes that device; if there is none it sends
   the same key again, which the Core accepts only once, ever. A `4xx` answer clears the stored key;
   after a `409` on such a repeat the app looks once more, because the first request may have
   finished in between.

   No `Idempotency-Key` is used for this. It would need the identical body again (the app version
   changes with an update), the Core repeats a stored `201` for a device that was removed since,
   and after a crash the key answers `409 conflict` for 24 hours although the device exists.

### Signing in again

The phone's device can stay on the Core after a session: when it ended without sign-out (refused
refresh token), or when sign-out could not remove the device (no answer, `429`, `5xx`, the stored
session cannot be read). The app then keeps only the device's public key. Because several accounts
can use one phone, it keeps the last five such keys, newest first (`earlier_public_keys`); a sixth
pushes the oldest out. They are only compared on the phone, never sent.

After the next sign-in, the first step that needs a device looks for all of them in one
`GET devices`. There is no such look on a phone that never had another session, and none once the
phone is registered. For the devices found in this account:

- **the phone still has the key pair:** the device is used again, nothing is registered;
- **the key pair is lost:** `DELETE devices/{id}` (nobody can use the device any more). If none can be
  used again, a new registration follows. This is the usual case after sign-out, which deletes the key
  pair, and also when the pair is lost in a running session. If the Core itself refuses the removal
  for good (a `4xx` other than `401`, `404`, `408`, `429`, in its own error format) the phone is
  registered anyway; an error page of something in between is a passing error.

A key goes from the list when its device is used again or removed (or `404`). One that is not found
stays, because it may be another account's: nothing of that account is sent and its device stays, as
this session may not remove it, until that account signs in on this phone again. If the Core
cannot answer the look, or the removal while no device can be used again, the call fails like any
other and the next try looks again.

Signing out before the phone is registered looks too, and removes what it finds. Account deletion
asks first which of the keys are the account's own and forgets those; the others stay.

Errors: `403 subscription_required`, `409 device_limit_reached` (the app opens Devices),
`409 conflict` (key already registered; a new key pair is made on the next try),
`429 rate_limited` (10 registrations an hour per account).

One registration runs at a time per session, and one that was sent is never cancelled: a cancelled `POST` that
the Core already handled would leave a device nobody knows, using up a slot. A cancelled connect
or prepare leaves at once, the registration finishes in the repository's own scope and the next
caller finds the device. Its answer is dropped when the session it was made for is over
(sign-out, another account), the next account does not wait for it, and a late `401` of an ended
session is never sent again with the next account's token (`SessionManager`).

Devices screen: `GET devices` (this phone is marked by the stored id), `DELETE devices/{id}` →
`204`. Removing this phone clears the stored id. Sign-out starts no new registration, waits up to
5 s for one in flight, removes this phone (`DELETE devices/{id}`) and then calls `auth/logout`. Without
a stored id but with an unanswered registration or earlier keys it looks for the devices by public
key first (up to 5 s more). If the device could not be removed, the app keeps its public key and the next sign-in to
the account replaces it ("Signing in again" above). Only a device the Core creates after that look
stays on the account until the user removes it.

### Prepare at sign-in

So that the first Connect finds everything ready, the app has the Core set the phone up in the
background (`ConnectPreparer`, `AccountRepository.prepare`): the registration above, then
`POST vpn/connect {device_id, prepare: true}` without `region_code`. The answer (`201`/`200`,
`provisioning` or `active`) is not used and not polled; the next normal connect asks again and gets
the ready connection. It never starts the tunnel, asks for no VPN consent, saves no config and
shows nothing.

- **When:** the VPN screen has a live answer (not the stored copy) with an active plan, the
  tunnel is down and no connect runs. So also when a plan is bought or a card redeemed later.
- **Only with `features.prepare_connect`** in `GET app/config`; off, missing or unknown means
  nothing happens. An older Core refuses the field (`422`), and a normal connect never sends it.
- **Once per sign-in:** a marker in the account DataStore (`prepare_account`, the account id) is set
  when a session starts and cleared when prepare or a normal connect succeeded, when this phone
  is removed from the devices, and on sign-out. Without it nothing is prepared: not for a session
  from before the app update, and a removed phone never comes back by itself.
- **Failures** (`503 no_server_available`, `403`, `429`, no network) are only logged, with the
  status; no new try for 15 minutes in this process and sign-in, whatever `Retry-After`
  says: prepares count towards the Core's connect limit (60 an hour per device), and a `503` is
  normal for a plan its fleet cannot serve. `404` or
  `409 conflict` from the connect: the phone was removed; the marker is cleared and the next Connect
  registers it again as below. A registration refused for good (`409 device_limit_reached` or
  `conflict`, `400`, `422`) clears the marker too, because every try costs one of the account's 10
  registrations an hour; the next Connect asks again and shows the message.
- **Connect during prepare** cancels it and takes over; it waits only for a registration in flight.
- **Network profile:** a successful prepare refreshes it after 5 s and once more 65 s later
  ("Network profile" below), so AUTO or a chosen country can connect locally from the first connect.

## Locations and connect

- `GET vpn/servers` → `[{region_code, country_code, cities, load, allowed}]`. The app lists the
  regions with `allowed: true`, plus AUTO (the stored list until the Core answers). Region codes are lower case (`sg`, `us-east`); when a
  country has more than one region, the city is shown with the country.
  The location sheet (`vpn/LocationSheet`, rows from `vpn/LocationList`) groups the regions by
  `country_code` (one row per country with its flag, sorted by the country's name in the app's
  language; a country with several regions opens to list them by `cities`) and shows `load`
  (`low`, `medium`, `high`; anything else is not shown). Give each region its own country: the Core
  takes a region's country from its first node, so a region whose nodes are in two countries
  appears under one of them. A country connect ("fastest in Bangladesh") needs the Core to accept a
  country code as a region; until then the user picks a city.
- `POST vpn/connect {device_id, region_code?}` (no `region_code` for AUTO) → `201` new or `200`
  existing connection `{id, status, server, config?}`.
- While `status` is `provisioning`, the app polls `GET vpn/connections/{id}` (five times after
  300 ms, then every second, up to 30 s in all) until it is `active`; then `config.text` is the tunnel configuration without
  `PrivateKey`.

| Answer | App |
|---|---|
| `403 subscription_required` | Connect is disabled; Renew is offered. |
| `403 forbidden` | The region is not in the plan: `app_region_not_allowed`, AUTO is suggested. |
| `403 bandwidth_limit_reached` | Message. |
| `503 no_server_available` | AUTO is suggested (or Retry when AUTO was chosen). |
| `404 not_found`, `409 conflict` | This phone was removed or revoked elsewhere: the stored id is cleared, the phone registers again with a new key and the connect is tried once more. |
| still `provisioning` after 30 s, or `failed` | `app_connection_not_ready`, Retry. |

### Connect and region switch flow

`VpnController.runConnect` decides per tap (CONNECT, or a new location while the tunnel is up
or connecting):

1. **AUTO** → a **local connect** when `NetworkProfileRepository.enabled`, `profileForAuto()` returns
   a profile (this device, before `expires_at`, the kill switch below), at least one of its servers
   has an `auto_rank`, the device key is stored and the phone has a network. Otherwise
   `POST vpn/connect` without `region_code`, as above.
   - **Order** (`ServerOrder.auto`): the servers with a rank, by rank. A server that stayed silent
     within the last hour while another one answered comes after the others (`SilentServers`: in
     memory, monotonic clock), so the next tap starts with the server that worked. At most **3**
     servers are tried (`LocalSwitchPolicy.maxAutoServers`), each as described under 2 (3 s).
   - Silence counts against a server only when another server answers in the same connect: a later
     one of the list, or the server the Core gave afterwards (its handshake). If nobody answered,
     nobody is marked: the phone may simply have had no connection. A cancelled attempt or a config
     the engine refused never counts. Region switches follow the same rule: it is the same server on
     the same network. A handshake clears the server. Everything is forgotten when the phone's
     network changes or is lost (`Application.onNetworkChange`), also for a wait that began before,
     and at sign-out.
   - All of them silent → the config that ran before is put back and the Core is asked at once
     (`reason=local_failed`), with **no** forced refresh and no second round: it answers with a server
     or with the real reason (plan ended, device removed).
   - No network (`NetworkPresence`; no connected network other than the VPN with internet access,
     validated or not) → no server is tried; the Core path answers at once with the error or the
     saved config. The same when the network goes away between two servers.
   - A connect never makes or waits for a profile request: with `features.local_switching` on (also
     the stored value right after the app started, "App config" below), the stored profile is used
     as it is; with it off and a profile not confirmed lately the Core is asked at once.
2. **A specific region** → the **local switch** (ADR-0048 Phase 4) when all of these hold:
   `NetworkProfileRepository.enabled`, `profileForSwitch()` returns a profile (this device,
   before `expires_at`, and the kill switch under "Network profile" below allows it), the profile has at least one server in the region, and the device key is
   stored. This also applies to CONNECT from DOWN ("instant connect"); the device's first connect
   qualifies only after "Prepare at sign-in", because the fleet address and the profile exist only
   once the Core has set the device up.
   - The region's servers are ordered by `ServerOrder` (rendezvous hashing: SHA-256 of the Core
     device id and the server public key, highest first), so a device always prefers the same
     server and devices spread over a region.
   - `LocalTunnelConfig` builds each server's config without the Core: the profile's address
     (and IPv6 address when present), DNS, MTU, the **server's own** obfuscation parameters on
     `[Interface]`, `[Peer]` with the server's key, endpoint, the profile's `AllowedIPs` and
     `PersistentKeepalive`, no `PresharedKey`. The text goes through `RouteConfig.build` (device
     private key, split-tunnelling line, the engine's parser). A server whose values do not pass
     (an obfuscation key outside the Core's list, a repeated key, a value with a line break or
     `#`, anything the parser refuses) is skipped; if none is left, the Core is asked at once.
   - Each config is saved and brought up like a Core config (`RouteTunnel` lock,
     `NonCancellable`). The engine rebuilds the interface (no in-place peer change yet). Then
     the server has **3 s** to complete a handshake, read from the engine's per-peer statistics
     (`RouteTunnelGateway` as `HandshakeProbe`); a handshake older than the switch does not
     count. No answer → the next server.
   - Every server failed → the config that ran before is put back (the app's own requests use
     the tunnel), then one forced refresh (`RefreshReason.SWITCH_FAILED`: 5 s floor, hourly
     budget, `Retry-After`). Unless it answers that there is no profile (`NOT_AVAILABLE`,
     `NO_DEVICE`, `UNAUTHENTICATED`), the profile is read again (a throttled, rate-limited or
     failed refresh keeps the stored one) and, with servers in the region, the order is tried
     once more. Then the old config is put back again and the Core path runs. If the tunnel
     was down before and cannot be brought down again, the old config is not saved onto the
     running tunnel (logged).
3. **The Core path** (no profile, expired, no server in the region, no order for AUTO, no network
   for AUTO, the feature off, no device key, no buildable server, an engine error, or every local
   attempt failed) → `POST vpn/connect {device_id, region_code?}` and polling, unchanged (no `scope`). Its
   `config.text` is used as it is, also for a session connection: never mixed with the fleet
   address. No network → the saved config (`useSavedConfig`), as before.

Nothing about the choice is sent to the Core. Another location picked during a switch cancels it and
keeps the config applied last until it applies its own; a later failure or Core connect first puts
back the config from before the first tap. A location picked while a disconnect runs is only
remembered.

**An attempt that is stopped** (a server is applied and has not answered yet). An unverified server
never stays: `VpnController.stopTunnel` → `RouteTunnel.putBack` brings the tunnel down and, in the
same step, saves the config from before the first tap again, with the DNS servers and split-tunnelling
apps chosen now, or deletes the tunnel if there was none. The tile, Always-on and the offline fallback
therefore never start a server that did not answer. A saved config that cannot be read is not "none":
then no server is tried and the Core is asked (`reason=saved_config_unreadable`). If the config from
before cannot be stored again (a full disk), the tunnel is deleted as if there had been none; the next
connect makes a new one.

| During an attempt | Tunnel | Saved config |
|---|---|---|
| Cancel/Disconnect | down | the one from before |
| Switched off with the Quick Settings tile (`RouteTunnel.switchedOff`) | down; no further server, no Core call | the one from before |
| The plan ends | down | the one from before |
| The session ends (login opens) | down, so that login does not go into it. A VPN whose server had answered keeps running; one started through the Core or from the saved config whose server has not answered goes down too, and stays saved | the one from before: what would be saved without the attempt. Nothing starts it by itself; log out deletes it |
| Log out, account deleted | down | deleted (`SignOutUseCase`); from `SignOutSteps.beginSignOut` until the end no connect applies a config (`VpnSessionMemory.signingOut`) |
| The screen is closed | the attempt goes on to its normal end, but starts nothing more than 60 s after the tap while no VPN screen is visible | as for that end; after 60 s as for Cancel |
| The process is killed | gone | the server applied last, answered or not (see below) |

- **Screen closed:** `VpnControllerHost` keeps the controller in the application's scope until the
  attempt has ended. A screen opened meanwhile gets the same controller, so it shows the attempt, can
  cancel it and cannot start a second one. A notice at the end is shown only if a screen is open.
  Android may freeze the process and let it run again hours later: the VPN must not come on then, so
  before every start of the tunnel the attempt stops like Cancel when no VPN screen is visible and the
  tap is more than 60 s ago (`VpnController.UNATTENDED_MILLIS`).
- **Process killed:** the config from before is only in memory. A second copy on disk would hold the
  private key once more, so there is none: the next connect replaces the config, but the tile or
  Always-on could start it before that.
- **Off by the system:** only the tile counts as Cancel. If another VPN app takes over during an
  attempt, the engine reports the tunnel as down, which looks like a rebuild: the next server is still
  tried and may take the VPN back, or fail if Android asks for consent again.
- **Interface:** changing servers tears the VPN interface down and builds it again (no in-place peer
  change yet). Without Android's "Block connections without VPN", other apps' traffic can leave
  outside the VPN for that moment, at every server tried and when the old config is put back; with
  it, traffic is blocked instead.
- **A server's name that cannot be looked up** (`DNS_RESOLUTION_FAILURE`): the engine tries for about
  10 s, which Cancel cannot interrupt (it takes effect right after). The next server is tried once; a
  second such failure ends the local attempt (`engine_error`). It is no silence. The engine's retries
  are left as they are: every start uses them, Always-on after a restart too.
- **Refused after silence:** when no server answered and the Core refuses the connect too, one ordinary
  profile refresh runs in the background, also after the screen is gone
  (`NetworkProfileRefresher.onConnectRefused`, `RefreshReason.CONNECT_REFUSED`). If the account has no
  profile any more, the next tap gets the Core's reason at once.

Each connect saves a config on a running tunnel, which passes through DOWN, so the connected
time restarts at the new server's first handshake (as with the Core path).

### How to measure a switch

Every connect and region change is recorded in memory (`VpnSessionMemory.switches`, the last
20) and logged once under `AmneziaWG/VpnController`, shown as `RouteVPN/VpnController` in the
in-app log viewer (Menu → Settings → View logs, which can also export it):

```
Connect: path=local from=up servers_tried=1 timeouts=0 refreshed=false tap_to_up_ms=640 tap_to_handshake_ms=910
Connect: path=core reason=local_failed from=up servers_tried=4 timeouts=4 refreshed=true tap_to_up_ms=21300 tap_to_handshake_ms=22100
```

- `path`: `local` (a region or AUTO), `local_after_refresh` or `core`; `reason` (Core only): `auto`
  (AUTO without an order in the profile), `disabled`, `no_network`, `no_profile`,
  `no_server_in_region`, `no_device_key`, `no_usable_server`, `saved_config_unreadable`,
  `engine_error`, `local_failed`.
- `tap_to_up_ms`: tap → config saved and the tunnel up. `tap_to_handshake_ms`: tap → first
  handshake with the new server (local: the 100 ms handshake check; Core: the tunnel's CONNECTED
  status, which the engine checks once a second, so up to about 1 s late); `none` if another tap
  or Disconnect came first.
- Lines starting `Local switch:` give the outcome of each step (timeouts, skipped servers, the
  refresh result, fell back to the Core) with counts only.

The lines hold no region, address, key, endpoint or obfuscation value. To measure a real BD → IN
switch: connect to one region and wait for CONNECTED, choose India, wait for CONNECTED, then
read the last `Connect:` line (`adb logcat -s AmneziaWG/VpnController`, or the exported log).
Compare with the Core path by choosing a region the profile lacks.

## Network profile

For local switching (ADR-0048 Phase 4) the app keeps the device's **fleet network profile**:
one interface address that works on every fleet server the device is installed on, and those
servers, so the app switches servers by reconfiguring the tunnel without asking the Core (see
"Connect and region switch flow" above). `account/network` fetches and stores it.

- `GET devices/{device_id}/network` (the stored Core device id), optional
  `If-None-Match: <stored ETag>` → `200 {data: NetworkProfile}` with a strong quoted `ETag`, or
  `304` with no body. Both are `Cache-Control: private, no-store`; the app keeps the profile
  itself.
- `NetworkProfile`: `device_id`, `address` (IPv4 with prefix, `10.200.0.2/32`), `address_v6`
  (null today), `dns[]`, `mtu`, `persistent_keepalive`, `allowed_ips[]`, `expires_at` (RFC 3339,
  the subscription end), `servers[]` of `{region_code, country_code, city, endpoint ("host:port"),
  server_public_key (Base64), obfuscation[] ({key, value}: AmneziaWG `Jc`, `Jmin`, `Jmax`,
  `S1`–`S4`, `H1`–`H4`, `I1`–`I5` and the 3.1 keys, per server), auto_rank?}`. No private key: the tunnel adds
  the device's own. `servers` can be empty or partial with a `200` (right after the first connect
  or a key rotation the other servers follow within seconds).
- `auto_rank` (optional, from 1): the server's place in the order for AUTO; 1 is tried first. Either
  every server has one or none has: an older Core sends none, and the Core leaves them out when
  the request came through the VPN and it cannot tell where the phone is. The ranks count only as a
  whole: one below 1, one used twice or a server without one means "no order in this answer"; no
  server is dropped for it. Servers dropped by the checks leave gaps. A `200` without an order keeps
  the stored profile's (same device, matched by `server_public_key`, numbered again); a server that
  had none is not tried for AUTO.
- **Checks** (`NetworkProfileParser`): the profile is refused if the device id, the IPv4 address,
  `expires_at`, every DNS server or every route is unusable, or if `device_id` is not the device
  asked for. A server is dropped (the others kept) for a region code that is not a Core region
  code, a country code that is not two letters, an endpoint that is not `host:port` (domain,
  IPv4, or `[IPv6]`, port 1–65535), a key that is not Base64 of 32 bytes, or an obfuscation list
  with an unknown or repeated key, more than 32 entries, or a value that is empty, longer than
  2048 characters, outside printable ASCII, padded with spaces or containing `#`. Obfuscation
  stays an ordered list of key/value pairs.

| Answer | App |
|---|---|
| `200` | Stored with its `ETag` and fetch time. |
| `304` | Kept; the fetch time is updated. |
| `404` (one body for every "not available": fleet off or excluding the account, no fleet address yet, inactive account/device/key/subscription, data used up, reclaim) | The stored profile is removed. A normal outcome, not an error. |
| `401` | Left to `SessionManager` (refresh, or the session ends); the stored profile is kept. |
| `429`, `503 service_unavailable` | No request before `Retry-After` (seconds; 60 s when missing, cut to 1 hour), forced or not; the stored profile is kept. |
| `400`, other status, unusable body, no answer | The stored profile is kept. |

- **Storage:** `NetworkProfileStore`, its own DataStore `network_profile` (one versioned JSON
  value, checked again on every read; a damaged file is replaced). It holds the device id the
  profile belongs to, the `ETag`, and the fetch time (wall clock for display, monotonic for the
  interval). App-private like the tunnel config, which holds the same kind of values. Cleared on
  sign-out (`RouteSignOutSteps.clearNetworkProfile`), by a `404`, and when the device id changes
  (re-registration); a profile of another device id is never returned or sent. The value also says
  whether the answer had an AUTO order and when one last came; the `ETag` of a profile stored by an older app version (without these fields) is not
  sent, so the next answer is a full `200` with the order and not a `304`. A second key,
  `network_profile_limits` (`RefreshLimits`: last call, the last hour's calls, `Retry-After`,
  "last answer was `404`"; no profile data), is kept by all of these, so restarts and a `404`
  bypass no limit.
- **Reading** (`NetworkProfileRepository.current()`, `.profile`) never calls the network and
  returns the profile only for the current device id and before `expires_at`.
- **Requests** go through `NetworkProfileRepository.refresh(reason)` only: one at a time (callers
  that arrive during a call share its result), at most one a minute (failures count), at most 30
  an hour, and after a `404` while `features.local_switching` is off at most one every 15
  minutes. The Core allows 120 an hour per device and 600 per account (`304` and `404` count).
  A forced refresh (`RefreshReason.SWITCH_FAILED`, for a failed local switch, and `PREPARED`, once
  after "Prepare at sign-in") waits only 5 s
  but keeps the hourly budget and `Retry-After`. No request without a session or a device id.
  These limits survive a process restart: the first refresh of a process reads the stored
  limits back (same boot: the monotonic clock; after a reboot: the wall clock).
- **Triggers** (`NetworkProfileRefresher`, started by `Application`): app start (signed in with
  a device id), a new device id while signed in (sign-in, registration; 30 s later, after the
  connect that gives the device its fleet address), a successful "Prepare at sign-in" (5 s later,
  then once more after 65 s for the servers that were not ready yet), the RouteVPN tunnel reaching its first
  handshake, 2 minutes after it comes up and then every 15 minutes while it is up, and 5 s after
  a network change (`Application.onNetworkChange`), and a live `/app/config` answer turning
  `features.local_switching` from true (the stored value at a start included) to false
  (`RefreshReason.FEATURE_OFF`), and the two for the AUTO order below. They never change the tunnel.
- **Age of the AUTO order:** while the VPN is up the app's requests go through it, and the Core may
  then send no `auto_rank`, so a profile confirmed a minute ago can hold an old order. The app
  therefore stores when the order itself was last received (`CachedNetworkProfile.ranksAtElapsedMillis`:
  a `200` with ranks, or a `304` to an `ETag` whose own answer had them; a carried-over order keeps its
  time). When the order is missing or older than 15 minutes, `refreshAutoOrder` makes one request while
  the tunnel is down: when the VPN screen becomes visible (`RefreshReason.VISIBLE`) and 5 s after the
  tunnel went down (`RefreshReason.TUNNEL_DOWN`, cancelled when it comes up again; tried once more
  after 65 s if there is still no current order). Neither is forced and no connect waits for them. An
  answer without an order (an older Core) counts as checked for 15 minutes (in memory), if the tunnel
  was down before and after the call, and without a stored profile nothing is asked. Monotonic times
  count only in the boot they come from (both clocks are stored). An `auto_rank` that is not a whole
  number means "no order", never a failed answer.
- **Enabled:** `NetworkProfileRepository.enabled` is `features.local_switching` (`GET
  app/config`, below) or a stored profile for this device: the Core can give staff accounts a
  profile while the flag is false.
- **Kill switch:** a local switch to a region reads `profileForSwitch()`. With the flag on it is `current()`.
  With the flag off a stored profile is used only if a `200`/`304` confirmed it within the last 15
  minutes (same boot); otherwise one non-forced refresh (`RefreshReason.SWITCH_CHECK`) decides and
  anything but `200`/`304` means the Core path. AUTO reads `profileForAuto()`: the same rule without
  a request, so an unconfirmed profile means the Core path at once. Staff accounts that still get
  `200` keep local switching.
  When the Core turns the feature off, a phone follows once it has read that: a running app with its
  next `/app/config` answer (and then at most 15 minutes on a profile confirmed just before). An app
  that starts later goes by the stored flag until its first live answer, so it may make one more
  local attempt; while `/app/config` cannot be reached this can repeat, for at most 7 days after the
  last "on". The servers no longer accept the device then, so nobody answers and the connect falls
  back to the Core.

## Account deletion

`POST profile/delete` with `{password}` for e-mail accounts (wrong: `401 invalid_credentials`)
or `{card_code}` (a card the account redeemed) for card accounts (wrong: `422 invalid_card`) →
`204`. The app then removes its session, tunnel and keys.

## App config

`GET app/config?platform=android` → `{platform, min_version_code, latest_version_code,
update_url, links, about, login, home, pages, features?, api?}`:

```json
{"data": {"platform": "android", "min_version_code": 10, "latest_version_code": 12, "update_url": "https://…",
  "links": {"renew": "https://…", "support": "https://…", "faq": null, "privacy": "https://…", "terms": "https://…", "website": "https://…"},
  "about": {"tagline": {"en": "…", "bn": "…"}, "company": "Route Technologies"},
  "login": {"notice": {"text": {"en": "…", "bn": "…"}, "url": null, "ends_at": "2026-12-24T21:00:00Z"},
            "banner": {"style": "offer", "icon": "moon", "country_code": null, "title": {"en": "…", "bn": "…"},
                       "text": {"en": "…", "bn": null}, "url": "https://…", "ends_at": null}},
  "home": {"banner": null},
  "pages": {"faq": 4, "privacy": null, "terms": 2}}}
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
  null`, `"about": null`, `"login": null` and `"home": null` when it cannot read its record ("not
  available now"): the app then keeps its stored copy, while a null member inside a block ("not
  set") hides that entry.
- **Login screen** (`login`; the Core's ADR-0050). `notice` is a line at the top, `banner` a card
  above the version, each null for none. `appinfo/LoginInfoParser` checks them with the Core's rules
  (texts at most 60 code points, the title 30; links as above). The app draws the banner itself:
  `style` `offer` is green, `news` blue; `icon` is `tag`, `moon`, `flag` (of `country_code`) or
  null. No picture is downloaded. An unknown style shows as `news` and an unknown icon as none; a
  notice or banner whose `ends_at` cannot be read is not shown. `LoginInfo.at` hides what has ended
  by the phone's clock, for the stored copy. The other language is shown when the app's own is not
  set. `auth/LoginNotices` hides both on a sideways phone and while the keyboard is open, and
  `auth/LoginColumn` keeps the form in its place when they appear.
- **VPN screen** (`home`; the Core's ADR-0051). `banner` is a card below the plan, null for none,
  with the same shape and rules as `login.banner` (`LoginInfoParser.parseHome`) and drawn by the
  same `ui/BannerCard`. `vpn/HomeBanner` decides whether it shows: not after its `ends_at` (also
  while the screen is open), and not once the user closed it. The app remembers the last closed one
  as a hash of its content without `ends_at` (`AppBanner.identity`, in `app_info`), so a new text,
  link or picture shows it again and a moved end does not. Closing is not reported to the Core.
  The screen asks for the config every time it becomes visible (at most one call in 5 minutes, see
  above).
- **Pages** (`pages`; the Core's ADR-0053). The version of each page that is written, null for one
  that is not. Unlike the other blocks, a missing `pages` (older Core) means that there are none;
  null as a whole means "not available now" and keeps the stored versions. See [App pages](#app-pages).
- **Google Play build** (`BuildConfig.GOOGLE_PLAY`). `appinfo/GooglePlayRule` removes the renew,
  website, FAQ, privacy and terms links and the links of the notice and the banners from everything
  `AppInfoRepository` hands out, and replaces `update_url` by the app's page on Google Play. Support
  stays, so its address must not be a page that sells plans.
- **API domains.** `api: {hosts}` or null: see [API domains](#api-domains).
- **Features.** `features.prepare_connect` (optional): `POST vpn/connect` accepts `prepare`; read
  through `AppInfoRepository.prepareConnect()`, which waits for an answer. `features.local_switching` (optional; `true` only when the Core runs
  `VPN_FLEET_MODE=all`) is read like the links (`appinfo/AppFeatures`): a missing or malformed
  block, a missing key or anything but a JSON `true` means false, and never fails the response.
  `AppInfoRepository.localSwitching` is the value of this process's last successful answer. Until
  there is one it is the last answer of an earlier process, stored with its time in `app_info`
  (`StoredFlag`; kept on sign-out: the Core sends everybody the same value), so the first connect
  after opening the app can be local, also while the Core cannot be reached. Missing, older than 7
  days or from the future counts as off. A live answer replaces it at once, "off" included, and is
  stored. `prepare_connect` is never taken from storage.
- **Stored copy.** A success that carries a block replaces that block in the DataStore
  `app_info` (`appinfo/AppInfoStore`, one versioned JSON value, checked again on every read; a
  field null in the answer becomes null). A damaged file is replaced by an empty one
  (`AppInfoStore.corruptionHandler`), so the next answer is stored again. A Core that does not send the keys keeps the stored
  copy. Sign-out does not clear it. A null link hides its button (Renew on the VPN screen and in
  the Menu; Support in the Menu and below the FAQ; FAQ, Privacy Policy and Terms of Service unless
  the page is written; Website on the About screen; a tagline that is null for the app's language falls back to English and hides when
  both are null); links open in the browser through `Navigation.openUrl`
  (https only).

## App pages

`GET app/pages/{faq|privacy|terms}`, public like `app/config` (no access token, no refresh); `404`
when the page is not written:

```json
{"data": {"page": "faq", "version": 4, "updated_at": "2026-12-20T10:00:00Z",
  "sections": [{"title": {"en": "…", "bn": null}, "text": {"en": "…", "bn": "…"}}]}}
```

- **Rules** (`pages/PageParser`, the Core's `NormalizePage`): 1 to 50 sections; a title is one line
  of at most 120 code points; a text is plain, at most 4000 code points, with `\n` line breaks, and
  a line that starts with `- ` is a bullet; the Core also limits a page to 256 KiB. No links or
  markup. Each has at least one language; the
  other one is shown when the app's own is missing. A page that breaks a rule is refused as a whole.
- **When it is fetched** (`pages/PageRepository`): on opening the page, if there is no stored copy or
  `app/config` names another version. The stored copy (`pages/PageStore`, DataStore `app_pages`, kept
  after sign-out) shows first, and a failed refresh keeps it without a message.
- **Where it opens** (`pages/PageTarget`): in the app when `app/config` names a version, else
  the page's link in the browser, else its entry is hidden. Used by the Menu and the line below
  "Create account". While a page is written, its link in `links` is the page's address on the website
  (for older app versions).

## App-only error codes

Outcomes the app makes itself, never sent by the Core (prefix `app_`): `app_invalid_card_format`,
`app_not_signed_in`, `app_two_factor_account`, `app_region_not_allowed`,
`app_connection_not_ready`.

## Debug mock

Debug builds with an empty `routevpnApiBaseUrl` use `MockBackendInterceptor`, which follows this
page (envelopes, codes, the device and connect flow, sample `app/config` links and texts on
`example.com`, the three pages, `features.local_switching` and `features.prepare_connect` `true`). `GET devices/{id}/network` answers `404` until
the device's first connect or prepare (and for another account's device or without a current
subscription), then a fixed profile: address `10.200.0.<n>/32`, two Singapore servers and one
each in `in`, `de` and `us-west`, sample obfuscation values that differ between servers,
endpoints on TEST-NET-3, server keys derived from fixed text and an `auto_rank` each, with an `ETag` and `304` for a
matching `If-None-Match`. Its KDoc lists the test accounts. JVM tests
run the whole client stack against it (`MockBackendInterceptorTest`, `AuthFlowMockBackendTest`,
`VpnMockBackendTest`).
