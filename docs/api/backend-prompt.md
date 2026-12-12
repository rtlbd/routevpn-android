# RouteVPN backend: task brief and API contract

This file is the brief for whoever builds the RouteVPN backend (a developer or an AI coding
agent): copy everything below the line into the task. The Android client in this repository is
built against this contract (`ui/src/main/java/org/amnezia/awg/account/`), so a change here is a
change to both sides.

Changes since the first version:

- Two-step login: the app first asks for "email or card number". For an email it calls
  `POST /auth/identify` to choose between the password step and registration.
- RouteVPN prepaid cards: a 12-digit card number logs in directly (`POST /auth/card`), with no
  email or password. Cards are generated in batches by an admin and stored only as an HMAC.
- `POST /account/redeem-card` adds a card's time to the signed-in account.
- `GET /me`, the token pair and `DELETE /account` carry the account kind (`email` or `card`).
- New error codes: `INVALID_CARD`, `CARD_EXPIRED`, `CARD_ALREADY_USED`.
- Card numbers are 12 digits (11 random + 1 Damm check digit), with stricter rate limits and an
  activation deadline per batch, because the shorter number is easier to guess.
- Device-bound refresh tokens: sign-in can carry a `device_key` (a P-256 public key held in the
  phone's Android Keystore); refreshing such a session needs a signature from that key, so a
  copied refresh token is useless on another device. Optional for clients: the current app does
  not send it yet and must keep working unbound; the backend must support both from the start.

---

# Task: Build the backend API for RouteVPN (AmneziaWG VPN service)

You are building the backend for **RouteVPN**, an Android VPN app built on the AmneziaWG
protocol (a WireGuard fork). The Android client already exists. Your backend must
implement the API contract below **exactly**, so the client can be built against it.

## Decisions (edit before starting)
- Two ways to sign in:
  1. **Email account:** email + password, with email OTP verification. No phone/SMS, no social
     login (for now).
  2. **Prepaid card:** a RouteVPN scratch card with a 12-digit number, sold offline. Entering the number
     signs in directly: no email, no password. The first use activates the card and creates a
     "card account".
- Payments: NOT in scope and NOT in the app. Time is added by prepaid cards, by an admin
  endpoint, and later by a payment webhook from the website. The app only reads subscription
  status.
- Stack: if there is no existing backend, use your recommended stack (e.g. Go, or
  Node/TypeScript with Fastify) + PostgreSQL + Redis. If a backend already exists, extend it
  and keep its conventions.
- Default device limit per subscription: 3.

## Architecture
1. **API server** (public, HTTPS only): auth, cards, subscription, locations, VPN config.
2. **PostgreSQL**: users, sessions, cards, subscriptions, servers, devices/peers.
3. **Node agent** on every VPN server: a small authenticated HTTP service (mTLS or
   a shared secret + allowlisted API-server IP) that runs `awg set <iface> peer ...` to
   add or remove peers and reports health and load. The API server never SSHes into nodes.
4. **Background jobs**: expire subscriptions → remove peers; health-check nodes; remove
   stale peers.

## Data model (minimum)
- `users`: id, kind (`email` | `card`), email (unique where not null, lowercase; null for card
  accounts), name (nullable), password_hash (argon2id; null for card accounts),
  email_verified_at, created_at, deleted_at
- `refresh_tokens`: id, family_id (one per sign-in; all rotations share it), user_id, device_id,
  token_hash, device_key (DER SPKI of the bound P-256 key, same for the whole family; null when
  unbound), refresh_nonce_hash (null when unbound), expires_at, revoked_at, replaced_by
- `otp_codes`: id, email, purpose (verify_email | reset_password), code_hash, expires_at (10 min), attempts
- `card_batches`: id, created_by, count, plan, duration_days, device_limit, activate_by, note,
  created_at
- `cards`: id, batch_id, code_hmac (unique), last4, plan, duration_days, device_limit,
  status (`new` | `active` | `redeemed` | `expired` | `revoked`), user_id (null until used),
  login_allowed (bool), activated_at, expires_at, created_at
- `subscriptions`: id, user_id, plan, starts_at, expires_at, device_limit, status,
  source (`admin` | `card` | `payment`), card_id (nullable)
- `servers`: id, country_code (ISO-3166 alpha-2), country_name, city, hostname, public_ip,
  port, awg_public_key, awg_params (JSON: Jc, Jmin, Jmax, S1, S2, S3, S4, H1–H4, I1–I5),
  subnet_v4, subnet_v6, dns, mtu, capacity, enabled, healthy, current_load, last_seen_at
- `devices`: id, user_id, device_id (client UUID), device_name, public_key, server_id,
  assigned_ip_v4, assigned_ip_v6, preshared_key, created_at, last_config_at

## API contract
Host: `https://api.rtlbd.com` (HTTPS only). Base path `/v1`, so every path below is under
`https://api.rtlbd.com/v1/`. JSON in and out. After sign-in, every request uses
`Authorization: Bearer <access_token>`.

**Every error uses this shape:**
```json
{ "error": { "code": "SUBSCRIPTION_EXPIRED", "message": "Human readable text" } }
```

**Error codes:** `VALIDATION_ERROR` (400), `INVALID_CREDENTIALS` (401),
`EMAIL_NOT_VERIFIED` (403), `TOKEN_EXPIRED` (401), `INVALID_TOKEN` (401),
`EMAIL_TAKEN` (409), `INVALID_OTP` (400), `OTP_EXPIRED` (400), `RATE_LIMITED` (429),
`INVALID_CARD` (401), `CARD_EXPIRED` (402), `CARD_ALREADY_USED` (409),
`SUBSCRIPTION_EXPIRED` (402), `NO_SUBSCRIPTION` (402), `DEVICE_LIMIT_REACHED` (403),
`NO_SERVER_AVAILABLE` (503), `COUNTRY_NOT_AVAILABLE` (404).

`RATE_LIMITED` responses carry a `Retry-After` header (seconds).

### Auth
| Method | Path | Body | Success |
|---|---|---|---|
| POST | /auth/identify | `{email}` | 200 `{exists, email_verified}` (see below) |
| POST | /auth/card | `{card_number, device_id, device_name, device_key?}` | 200 TokenPair (see Prepaid cards) |
| POST | /auth/register | `{email, password, name}` | 201 `{}`; sends a 6-digit OTP by email |
| POST | /auth/resend-otp | `{email, purpose}` | 200 `{}` (always) |
| POST | /auth/verify-email | `{email, code, device_id, device_name, device_key?}` | 200 TokenPair |
| POST | /auth/login | `{email, password, device_id, device_name, device_key?}` | 200 TokenPair |
| POST | /auth/refresh | `{refresh_token, proof?}` | 200 TokenPair (rotate the token; reuse of an old token revokes the whole chain; `proof` is required for bound sessions, see Device-bound refresh tokens) |
| POST | /auth/logout | `{refresh_token}` | 204; revokes the token AND removes this device's peer |
| POST | /auth/forgot-password | `{email}` | 200 `{}` (always) |
| POST | /auth/reset-password | `{email, code, new_password}` | 200 `{}`; revokes all refresh tokens |
| GET | /me | — | Me (below) |
| POST | /account/redeem-card | `{card_number}` | 200 Subscription; adds the card's time to this account |
| DELETE | /account | `{password}` for email accounts, `{card_number}` (the card it was created with) for card accounts | 204; deletes the user, removes all peers (Google Play requires this) |

`POST /auth/identify` drives the app's two-step login: `exists: true` → the app asks for the
password; `exists: false` → the app opens registration with the email filled in. It reveals
whether an email is registered; that is an accepted product trade-off, so it must be rate
limited (10/min per IP, 5/min per email) and answer in roughly constant time.
`email_verified: false` lets the app send the user to OTP verification instead of the password
step. Malformed email → 400 `VALIDATION_ERROR`. `forgot-password` still always answers 200.

TokenPair:
```json
{ "access_token": "...", "access_expires_in": 900,
  "refresh_token": "...", "refresh_expires_in": 2592000,
  "refresh_nonce": "...",
  "user": { "id": "...", "kind": "email", "email": "rahim@example.com", "name": "Rahim",
            "card_last4": null } }
```
`refresh_nonce` is present only for device-bound sessions (below); omit it otherwise.
For a card account: `"kind": "card", "email": null, "name": null, "card_last4": "3456"`.

Me (`GET /me`): `{id, kind, email, name, email_verified, card_last4}` with the same null rules.

Password rules: at least 8 characters. Rate limits: login 5/min per IP+email,
OTP requests 3 per 10 minutes per email, OTP verify max 5 attempts per code.

### Device-bound refresh tokens
Goal: a refresh token copied off a phone (backup, malware, a debugging tool) is useless anywhere
else. The phone keeps a signing key in the Android Keystore (hardware-backed where the phone has
it, never exportable); the server only ever sees the public key. This is not mTLS: no client
certificates, no CA.

**Key:** ECDSA P-256. `device_key` = standard base64 (with padding) of the DER
SubjectPublicKeyInfo. Android 6.0+ clients send it with `/auth/login`, `/auth/card` and
`/auth/verify-email`; Android 5.x clients (no Keystore EC keys) and current app versions do not.
Both must work.

**Binding at sign-in:**
1. Validate `device_key`: at most 200 characters, parses as an uncompressed P-256 point on the
   curve. Anything else (RSA, other curves, garbage) → 400 `VALIDATION_ERROR`.
2. The new refresh-token family stores `device_key`. Every TokenPair of a bound family carries a
   fresh `refresh_nonce`: 32 random bytes, base64url without padding, single use, stored only as
   a hash on that refresh-token row.
3. Without `device_key` the family is unbound and behaves exactly as before (no
   `refresh_nonce`).
4. A family's binding never changes: it cannot be added, removed or replaced later. A new key
   means a new sign-in (new family).

**Refresh of a bound family:** `POST /auth/refresh {refresh_token, proof}`.
`proof` = standard base64 of the DER-encoded ECDSA signature (SHA256withECDSA) over the UTF-8
bytes of `routevpn-refresh-v1:` followed by the `refresh_nonce` the client received with that
refresh token. The server:
1. Looks up the refresh token with the existing rules (expired, revoked, reuse of a rotated
   token → 401 and revoke the family).
2. If the family is bound: `proof` is required. Verify it with the stored key over the nonce
   stored for this exact token. Missing, malformed or invalid → 401 `INVALID_TOKEN` **and revoke
   the whole family**: a bound token presented without its key is treated as stolen. Never fall
   back to unbound handling (no downgrade).
3. On success, rotate as usual; the new refresh token gets a new nonce, returned as
   `refresh_nonce`. Old nonces never verify again.
4. For an unbound family, ignore `proof` if one is sent.

**Notes:**
- Access tokens stay plain bearer tokens with the 15-minute TTL; only refresh is bound (accepted
  trade-off, no per-request signatures).
- If the phone loses its key (app data cleared, Keystore reset), refresh fails with 401 and the
  app signs in again. That is expected.
- Logout and account deletion revoke the family as today.
- Never log `refresh_nonce` or `proof`; `device_key` needs no logging either.
- Key attestation (proving the key is hardware-backed) is not required now; keep the schema open
  for it.

### Prepaid cards
**Card number format:** 12 digits, digits only, printed without separators (for example
`123456789018`). The first 11 come from a CSPRNG (Go `crypto/rand`); the 12th is the **Damm**
check digit of the first 11 (standard order-10 quasigroup), which catches every single-digit
typo and every swap of two neighbouring digits. The app rejects any number whose check digit is
wrong, so a card printed without it can never be used. Never issue sequential or patterned
numbers, and never reuse a number (also not after it expired or was revoked).

**Input:** the server trims leading and trailing whitespace and accepts exactly 12 ASCII digits;
anything else (a dash, a space inside the number) → 400 `VALIDATION_ERROR`. The app lets users
type spaces or dashes for readability, strips them, checks length and the Damm digit, and sends
only the 12 digits, so typos never reach the server.

**Storage:** never store the number. Store `code_hmac = HMAC-SHA256(pepper, digits)` and
`last4`. The pepper is a server secret (secret manager, not the database), with a documented
rotation procedure. A plain unsalted hash is NOT acceptable: 10^11 numbers can be brute-forced
offline from a leaked database in minutes.

`POST /auth/card` `{card_number, device_id, device_name}`:
1. Trim and validate (exactly 12 digits, Damm check digit). Invalid → 400 `VALIDATION_ERROR`.
2. Look up by HMAC. Not found, `revoked`, or `login_allowed = false` → 401 `INVALID_CARD`
   (one code for all three; do not reveal which).
3. `new` → activate: create a card user (`kind = card`), a subscription with
   `starts_at = now`, `expires_at = now + duration_days`, `device_limit` from the card,
   `source = card`; set the card `active`, `user_id`, `login_allowed = true`, `activated_at`.
4. `active` and not expired → sign in as the card's user.
5. Expired → 402 `CARD_EXPIRED`.
6. Return a TokenPair (same refresh-token rules as email sign-in). The device limit is enforced
   by `POST /vpn/config`, as for email accounts.

The card number is a bearer credential: whoever knows it can sign in. With 12 digits there are
only 10^11 numbers, so every guess hits one of N unused or active cards with probability
N / 10^11; the limits below must hold even against many IPs:
- `/auth/card` and `/account/redeem-card` per IP: 5/min and 10/hour; after 5 failures from an IP
  within an hour, block that IP for 24 hours. Per `device_id`: 10 attempts per day.
- Count failures across all IPs. Above a threshold (start with 200 per hour) slow every
  `/auth/card` request down (for example a fixed 2-second delay) and alert the admins: that is
  distributed guessing.
- Keep the pool of guessable cards small: a batch gets an activation deadline
  (`activate_by`, default 180 days after creation); a `new` card past it is treated as
  `revoked`. Revoke lost or leaked batches at once.

`POST /account/redeem-card` `{card_number}` (signed in, either kind):
- Same validation and lookup. Only a `new` card can be redeemed; otherwise 409
  `CARD_ALREADY_USED` (or 401 `INVALID_CARD` for unknown/revoked).
- Extends the account's subscription by `duration_days` from `max(now, expires_at)`; takes the
  larger `device_limit`. Marks the card `redeemed`, `user_id` = this user,
  `login_allowed = false`: a redeemed card never signs anyone in, so a card added to an email
  account cannot be used to enter that account without its password.
- Returns the updated Subscription.

### Subscription
`GET /subscription` →
```json
{ "active": true, "plan": "monthly", "expires_at": "2027-01-11T00:00:00Z",
  "device_limit": 3, "devices_used": 1 }
```
If the user never subscribed: `{ "active": false, "plan": null, "expires_at": null, ... }`.
Same shape for card accounts.

### Locations
`GET /locations` → only countries with at least one enabled + healthy server:
```json
{ "locations": [ { "country_code": "SG", "country_name": "Singapore", "server_count": 2 } ] }
```
The client adds "AUTO" itself. Do not return it.

### VPN config (the core endpoint)
`POST /vpn/config`
```json
{ "country": "auto", "public_key": "<base64 WireGuard public key>",
  "device_id": "<client UUID>", "device_name": "Pixel 8" }
```
`country` is `"auto"` or an ISO alpha-2 code.

Logic:
1. Require an active subscription (else 402).
2. Look up the device by (user_id, device_id). If it is new and devices_used >= device_limit,
   return 403 `DEVICE_LIMIT_REACHED`.
3. Pick a server. `auto` = the healthy, enabled server with the lowest load/capacity ratio
   (optionally prefer the country from GeoIP of the request). A specific country = the least
   loaded healthy server in that country.
4. If the device already has a peer on a different server, or a different public_key,
   remove the old peer through that node's agent first.
5. Allocate a free IP in the server's subnet (unique per server; reuse the device's
   existing IP when the server is the same). Generate a preshared key.
6. Add the peer on the node with AllowedIPs = the assigned /32 (and /128).
7. Return:
```json
{ "server": { "id": "...", "country_code": "SG", "city": "Singapore" },
  "config": "[Interface]\nAddress = 10.8.0.5/32, fd00::5/128\nDNS = 1.1.1.1\nMTU = 1280\nJc = 4\nJmin = 40\nJmax = 70\nS1 = 0\nS2 = 0\nH1 = 1\nH2 = 2\nH3 = 3\nH4 = 4\n\n[Peer]\nPublicKey = <server pubkey>\nPresharedKey = <psk>\nEndpoint = 203.0.113.10:51820\nAllowedIPs = 0.0.0.0/0, ::/0\nPersistentKeepalive = 25\n" }
```
**Important:**
- The config must NOT contain `PrivateKey`. The client generates its own keypair and adds
  the private key locally. The private key never leaves the phone.
- The AmneziaWG obfuscation params (Jc, Jmin, Jmax, S1–S4, H1–H4, I1–I5) must exactly match
  that server's interface config. Only include the ones the server uses. `Jmin` must not be
  greater than `Jmax`: the client engine refuses such a config.
- Keys accepted by the client parser: `[Interface]`: Address, DNS, MTU, Jc, Jmin, Jmax,
  S1, S2, S3, S4, H1, H2, H3, H4, I1–I5. `[Peer]`: PublicKey, PresharedKey, Endpoint,
  AllowedIPs, PersistentKeepalive.
- The endpoint must be idempotent: calling it again with the same device/server/key returns
  the same IP and does not create duplicate peers.

### Devices
- `GET /devices` → `{ "devices": [ {id, device_name, country_code, last_config_at, current: bool} ] }`
- `DELETE /devices/{id}` → 204; removes the peer (lets users free a slot)

### App config (optional)
`GET /app/config` (no auth) → `{ "min_version_code": 17, "latest_version_code": 18, "update_url": "..." }`

### Admin (protected by a separate admin token, not used by the app)
- `POST /admin/subscriptions` `{email, plan, days, device_limit}` → grant or extend
- `POST /admin/card-batches` `{count (max 10000), plan, duration_days, device_limit, activate_by?, note}` →
  returns the card numbers **once**, as CSV, in this response only; afterwards only `last4`
  and the HMAC exist. `GET /admin/card-batches` lists batches with counts per status.
- `POST /admin/cards/revoke` `{card_number}` or `{batch_id}` → revoke (a lost or leaked batch)
- `GET /admin/cards/lookup` `{card_number}` (all 12 digits, exact match by HMAC) or `{last_digits}`
  (the last 1–4 digits, matched against `last4`; may return many cards) → status, user,
  activation and expiry dates
- `GET/POST/PATCH /admin/servers` → manage servers (enable/disable, params)

## Background jobs
- Every 5 minutes: for subscriptions past `expires_at`, remove all of the user's peers from
  their nodes and mark the subscription expired (and an active card `expired`). **This is the
  real enforcement.** The client-side check is only UI.
- Every 1 minute: health-check node agents and update `healthy`, `current_load`, `last_seen_at`.
- Daily: remove peers with no handshake for 30+ days (ask the agent for latest-handshake).

## Security requirements
- HTTPS only; HSTS. Give us the TLS public key hashes (SPKI SHA-256, primary + backup),
  because the app will pin them.
- Access token: JWT, 15-minute TTL, signed with a rotatable key. Refresh token: opaque
  random value; store only its hash; rotate on every use; detect reuse.
- Device-bound sessions: verify the refresh `proof` against the stored P-256 key and the nonce
  of that exact token; a missing or bad proof on a bound family revokes the family. No
  downgrade to unbound.
- Passwords: argon2id. OTP: 6 digits, stored hashed, 10-minute TTL.
- Card numbers: HMAC with a server-side pepper (above); shown in logs, admin screens and
  support tools only as `•••• 3456`.
- Never log passwords, tokens, OTPs, card numbers or private keys. Log VPN connections
  minimally (no traffic logs).
- Node agent: reachable only from the API server (firewall + mTLS); it validates every
  public key and IP before running `awg`.
- Validate `public_key` as 32-byte base64. Validate `country` against the existing
  locations.

## Deliverables
1. `openapi.yaml` (OpenAPI 3.1) matching this contract **exactly**. Share it first, before
   implementing, so the Android client can start in parallel.
2. The API server source, DB migrations, the node agent, and the jobs.
3. `docker-compose.yml` for local development (API + Postgres + Redis + a mock node agent),
   plus seed data: 2 email test users (one active, one expired subscription), one unused card,
   one expired card, and 3 fake servers in 2 countries. Seed card numbers are test values
   documented in the README, never real cards.
4. A staging URL the Android team can test against.
5. Tests: auth flows (including refresh-token reuse), device-bound refresh (sign-in with a
   `device_key` returns `refresh_nonce`; a valid proof rotates and returns a new nonce; a
   missing proof, a proof from another key or a proof over an old nonce → 401 and the family is
   revoked; malformed `device_key` → 400; unbound sign-in still refreshes without proof),
   identify, card activation and second
   sign-in, expired card, redeem into an email account (and that the redeemed card then cannot
   sign in), card rate limiting and lockout, subscription gating, device limit, idempotent
   `/vpn/config`, IP allocation without collisions under concurrency, and peer removal on
   expiry/logout/account deletion.
6. A README covering deployment, the env vars, how to add a new VPN server, how to create and
   distribute a card batch, and how to rotate keys and the card pepper.

## Acceptance check
Running `docker compose up` and then this sequence with curl must work:
identify (unknown email → `exists: false`) → register → verify-email → identify
(`exists: true`) → (admin grants subscription) → login → GET /subscription (active) →
GET /locations → POST /vpn/config (auto) → POST /vpn/config (SG, same device: the old peer is
removed and the new one added) → logout (peer removed). Then, for cards: admin creates a batch
of 2 → POST /auth/card with the first (activates; card account) → GET /me (`kind: card`) →
POST /vpn/config → POST /account/redeem-card with the second (expiry extended) →
POST /auth/card with the second → 401 `INVALID_CARD`. Then, for device binding: create a P-256
key (`openssl ecparam -name prime256v1 -genkey`) → login with its `device_key` (TokenPair has
`refresh_nonce`) → refresh with a `proof` signed by `openssl dgst -sha256 -sign` (new
`refresh_nonce`) → refresh again without `proof` → 401 → refresh with a valid proof for the
latest token → 401 (the family was revoked).
