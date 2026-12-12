# RouteVPN backend brief (superseded)

This file held the brief and API contract the app was first built against, before the backend
existed. The backend is now **RouteVPN Core** (`rtlbd/routevpn-core`), whose OpenAPI document is
the contract, and the app talks to it as described in [core-api.md](core-api.md).

The old brief is in this file's Git history. Its endpoints (`/v1/auth/card`, `/v1/me`,
`/v1/vpn/config`, upper-case error codes and others) are not served by the Core and must not be
used.
