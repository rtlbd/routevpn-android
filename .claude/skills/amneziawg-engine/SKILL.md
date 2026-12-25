---
name: amneziawg-engine
description: How RouteVPN's AmneziaWG engine is built and wired (tunnel module, GoBackend, AwgQuickBackend, libwg-go JNI, config parser, AWG obfuscation keys) and the rules for touching it. Use before reading or changing anything under tunnel/, tunnel/tools/libwg-go, the Config/Interface/Peer parser, the Go toolchain pin or the amneziawg-go dependency, or when a feature needs to start, stop, configure or query a tunnel.
---

# AmneziaWG engine (RouteVPN)

RouteVPN ships the AmneziaWG engine inherited from amneziawg-android / wireguard-android. It works
and is the product. **Integrate with it; do not replace, fork the protocol, or reimplement it.**
New app features (login, subscriptions, server lists, Compose screens) sit *on top of* the existing
`Backend` API.

## Map

| Layer | Path | Language |
|---|---|---|
| Public engine API | `tunnel/src/main/java/org/amnezia/awg/backend/Backend.java`, `Tunnel.java`, `Statistics.java`, `StatusCallback.java`, `BackendException.java` | Java |
| Userspace backend (the one the app uses) | `tunnel/src/main/java/org/amnezia/awg/backend/GoBackend.java` (inner `GoBackend.VpnService`) | Java |
| Kernel backend (root + kernel module; kept in `:tunnel`, not selected by the app) | `tunnel/src/main/java/org/amnezia/awg/backend/AwgQuickBackend.java`, `util/RootShell.java`, `util/ToolsInstaller.java` | Java |
| JNI bridge class | `tunnel/src/main/java/org/amnezia/awg/GoBackend.java` (static `native` methods) | Java |
| JNI glue | `tunnel/tools/libwg-go/jni.c` (`Java_org_amnezia_awg_GoBackend_*`) | C |
| Go engine entry points | `tunnel/tools/libwg-go/api-android.go` (`awgTurnOn`, `awgTurnOff`, `awgGetSocketV4/V6`, `awgGetConfig`, `awgVersion`, `awgDnsSocket`) | Go |
| DNS hook (RouteVPN's own) | `tunnel/tools/libwg-go/dnshook` (no cgo, tested with `go test`), wrapped around the TUN device in `awgTurnOn`; `awgDnsSocket` in `api-android.go`/`jni.c`/`GoBackend.java`. Packets to 198.18.0.53 never enter the tunnel: UDP 53 goes to the app as `client IPv4, port, DNS message` datagrams, TCP is refused with a reset. Other packets pass unchanged | Go |
| Go deps / toolchain | `tunnel/tools/libwg-go/go.mod` (`github.com/amnezia-vpn/amneziawg-go`), `Makefile` (`GO_VERSION` + SHA-256 per platform) | Go/Make |
| Native build | `tunnel/tools/CMakeLists.txt` → `libwg-go.so`, `libwg.so`, `libwg-quick.so`; submodules `tunnel/tools/amneziawg-tools`, `tunnel/tools/elf-cleaner` | CMake |
| Config model + parser | `tunnel/src/main/java/org/amnezia/awg/config/` (`Config`, `Interface`, `Peer`, `InetEndpoint`, `InetNetwork`, `Attribute`, `BadConfigException`) | Java |
| Keys | `tunnel/src/main/java/org/amnezia/awg/crypto/` (`Curve25519`, `Key`, `KeyPair`) | Java |
| App glue | `ui/.../Application.kt` (`createBackend()`: always `GoBackend`, plus the Always-on callback), `ui/.../model/TunnelManager.kt`, `ObservableTunnel.kt`; RouteVPN tunnel in `ui/.../vpn/RouteTunnel.kt`, `RouteConfig.kt` | Kotlin |

## Hard constraints

1. **JNI names are ABI.** `jni.c` exports `Java_org_amnezia_awg_GoBackend_<method>`, which binds to
   the class `org.amnezia.awg.GoBackend`. Do not rename/move that class, its package, or its
   `native` methods, and do not change the Java `namespace` (`org.amnezia.awg`). The applicationId
   (`io.routedns.awg`) is separate and may differ from the namespace.
2. **R8 keeps natives** via `-keepclasseswithmembernames class * { native <methods>; }` in
   `ui/proguard-android-optimize.txt`. Keep it. Release builds are minified; a missing keep rule
   only fails at runtime (`UnsatisfiedLinkError`) on a release build.
3. **Toolchain pin.** `GO_VERSION` in `tunnel/tools/libwg-go/Makefile` is pinned with SHA-256 per
   platform and read by CI (`scripts/ci/go-checks.sh`, `.github/workflows/ci.yml`). When bumping
   Go, update every hash and keep `go.mod`'s `go` line ≤ the pinned version. When bumping
   `amneziawg-go`, run `go mod tidy` and the full Go checks.
4. **Upstream code stays close to upstream.** Files carrying WireGuard/Amnezia copyright headers
   are merged from upstream; keep diffs minimal and isolated so future merges stay cheap. Put new
   RouteVPN logic in new files/classes in `ui/` (or a new module), not inside `GoBackend`.
5. **Single userspace tunnel.** `GoBackend` runs one tunnel at a time (`currentTunnel`,
   `currentTunnelHandle`); `setState(UP)` on another tunnel brings the current one down first and
   rolls back on failure. The app keeps a single tunnel, "RouteVPN" (`vpn/LegacyTunnelCleanup`
   deletes any other on start); multiple concurrent tunnels would need `AwgQuickBackend`, which
   the app no longer selects (no kernel-module or tools-installer setting).
6. **Threading.** `Backend.setState/getState/getStatistics` block (DNS pre-resolution retries up to
   10 s, VpnService start waits 2 s). Call them on `Dispatchers.IO`, as `TunnelManager` does.
   Never from the main thread.
7. **Do not log secrets.** Never log `Config` text, `toAwgUserspaceString()`, `toAwgQuickString()`,
   private/preshared keys or `I1`–`I5`/`H1`–`H4` values. Tags follow `"AmneziaWG/<Class>"`.

## Tunnel-up sequence (GoBackend.setStateInternal)

1. `config == null` → `BackendException(TUNNEL_MISSING_CONFIG)`.
2. `VpnService.prepare(context) != null` → `VPN_NOT_AUTHORIZED` (the UI must run the consent
   intent first; see the `vpn-lifecycle` skill).
3. Start `GoBackend.VpnService`, wait ≤ 2 s → else `UNABLE_TO_START_VPN`.
4. Pre-resolve every peer endpoint (10 tries, 1 s apart) → else `DNS_RESOLUTION_FAILURE`.
5. `config.toAwgUserspaceString()` → UAPI text for `IpcSet`.
6. `VpnService.Builder`: session name, include/exclude apps, addresses, DNS servers, search
   domains, routes from every peer's AllowedIPs, `allowFamily(AF_INET/AF_INET6)` **unless** there
   is exactly one peer with a `/0` route (that is the built-in "kill-switch" semantics), MTU
   (default **1280**), `setMetered(false)` (Q+), `setUnderlyingNetworks(null)` (M+),
   `setBlocking(true)`.
7. `establish()` → `awgTurnOn(name, tun.detachFd(), goConfig)`; negative handle →
   `GO_ACTIVATION_ERROR_CODE`.
8. `protect()` the Go UDP sockets (`awgGetSocketV4/V6`) so the encrypted traffic bypasses the TUN.
9. `launchStatusJob()` polls `getLastHandshake` every 1 s and reports `StatusCallback.onStatusChanged(true)`
   after the first handshake (`TunnelManager` maps this to `ConnectionStatus.CONNECTED`).

Down: stop status job → `awgTurnOff(handle)` → `stopSelf()` the VpnService. If the system destroys
the service (another VPN app takes over, user revokes), `VpnService.onDestroy` turns the tunnel off
and reports `State.DOWN`.

## AmneziaWG config keys

`[Interface]`: `Address`, `DNS` (IPs and search domains), `ExcludedApplications`,
`IncludedApplications` (mutually exclusive), `ListenPort`, `MTU`, `PrivateKey`, and the
obfuscation/tuning keys `Jc`, `Jmin`, `Jmax`, `S1`–`S4`, `H1`–`H4`, `I1`–`I5`,
`HeaderProtectionKey`, `ContentPaddingAddition`, `RekeyAfterTime`, `RekeyTimeout`,
`RejectAfterTime`, `KeepaliveTimeout`, `MaxHandshakeAttempts`, `RandomTrailers`, `DisableCookies`.
`[Peer]`: `PublicKey`, `PresharedKey`, `AllowedIPs`, `Endpoint`, `PersistentKeepalive`.

- Parsing: `Config.parse(InputStream)`; errors are `BadConfigException(section, location, reason, text)`.
  Show users `ErrorMessages[e]` (`ui/.../util/ErrorMessages.kt`), not raw exception text.
- Serialisation: `toAwgQuickString()` (file/awg-quick format, contains secrets) and
  `toAwgUserspaceString()` (UAPI for the Go engine, contains secrets).
- Since amneziawg-go v3.1.20261116, `IpcSet` rejects `Jmin > Jmax` (and negative lengths in
  `I1`–`I5` tags); the Java parser does not check this, so such configs fail at `awgTurnOn`
  (`GO_ACTIVATION_ERROR_CODE`).
- AWG parameters must match the server exactly; a mismatch looks like "no handshake", not an error.
  Never "normalise" or default them in app code — pass through what the server/API sends.
- When adding a key: parser + builder + both serialisers + `ConfigTest` cases. There is no
  tunnel editor in the app any more (configs come from the RouteVPN API), so no UI proxy to update.
  Confirm the key exists in the pinned `amneziawg-go` (`IpcSet` rejects unknown keys →
  `awgTurnOn` returns -1).

## Integrating server-provided configs (RouteVPN backend)

Fetch → `Config.parse()` → `TunnelManager.create(name, config)` or `setTunnelConfig()` →
`setTunnelState(UP)`. In the app this is `vpn/VpnController` → `RouteConfig` (adds the device
private key; drops per-app lines from the server and adds at most one `ExcludedApplications` or
`IncludedApplications` line from the phone's split-tunnelling setting, `splittunnel/SplitTunnelRules`)
→ `RouteTunnel` (the "RouteVPN" tunnel). Configs come only from the RouteVPN API:
there is no QR, file or zip import, and no export. Keep the received config only in the app's
private storage via the existing `ConfigStore` (see `secure-config-storage` for at-rest
protection). Do not write configs to shared storage, logs, crash reports or analytics.

## Verify changes

```sh
./gradlew :tunnel:testDebugUnitTest            # parser/serialiser tests
scripts/ci/go-checks.sh                        # gofmt, vet, staticcheck, govulncheck (needs JDK + Go per Makefile)
./gradlew :ui:assembleDebug                    # builds libwg-go.so for all ABIs
./gradlew :ui:assembleRelease                  # catches R8/JNI keep problems (unsigned)
```

On device: `SmokeTest.nativeLibraryLoadsAndReportsAVersion` proves the JNI binding; a real
handshake needs the `tunnel-testing` skill.
