# Code review standards

These are the standards every pull request to RouteVPN for Android is reviewed against. Authors
use them to review their own diff before asking for review; reviewers use them to decide whether
to approve. The process (who reviews, how to request changes, merging) is in
[CONTRIBUTING.md](CONTRIBUTING.md).

## What this repository contains

| Area | Path | Language | Notes |
|---|---|---|---|
| App UI | `ui/` | Kotlin, XML views | RouteVPN screens (launch, login, VPN home, account, devices, settings, log viewer), account layer, `TunnelManager`, Quick Settings tile, boot receiver |
| Tunnel library | `tunnel/src/main/java` | Java | Configuration parser (`config/`), backends (`GoBackend`, used by the app; `AwgQuickBackend`, kept but not selected), root shell utilities |
| Native library | `tunnel/tools/libwg-go` | Go + cgo + JNI | `libwg-go.so`, built per ABI by the NDK with the Go release pinned in its `Makefile` |
| Native tools | `tunnel/tools/amneziawg-tools`, `elf-cleaner` | C (submodules) | Upstream code; not edited here |
| CI/CD | `.github/`, `scripts/ci/` | YAML, Bash, Python | See [docs/ci-cd/](docs/ci-cd/README.md) |

`tunnel/` and the lifecycle core of `ui/` (`Application`, `TunnelManager`, `ObservableTunnel`,
`configStore/`, the tile, the boot receiver, the log viewer) are inherited from
[amneziawg-android](https://github.com/amnezia-vpn/amneziawg-android) and wireguard-android. Keep
changes to that code minimal and well contained, so upstream fixes keep merging cleanly. The
inherited tunnel list, editor, QR import and settings screens were removed by product decision;
do not bring them back from upstream merges.

There is no SQL database, frontend web app or container image in this repository. The RouteVPN
backend (account, subscription and configuration API) lives in a separate repository; the Go
service rules below apply there and to any Go service code added later.

## How to review

1. Read the pull request description first. A pull request with an empty template section, or one
   that mixes unrelated changes, goes back to the author before line-by-line review.
2. Check CI. Do not approve while a required check is failing or has not run.
3. Review the whole diff, including tests, docs and workflow changes. Pull the branch and run it
   for UI, tunnel or permission changes.
4. Label each comment: **blocking** (must change before merge), **suggestion** (author decides),
   **question**, or **nit** (style, optional). Explain why, not only what.
5. Approve only when you would be comfortable shipping the change to users today.

## 1. Code quality and maintainability

- The change does one thing, and the pull request title and description say what it is.
- Names say what something is or does; no unexplained abbreviations. Functions are short enough
  to understand without scrolling, and do one job.
- No dead code, commented-out code, debugging output or leftover TODOs without an issue link.
- Follow the style of the surrounding code: Kotlin official style in `ui/`, the existing Java
  style in `tunnel/` (including `@NonNullForAll` packages and `Optional` for absent values), and
  `gofmt` for Go.
- Comments explain *why*, not what the code already says. Public Java/Kotlin APIs that other
  modules use have KDoc/Javadoc.
- User-visible text is in `ui/src/main/res/values/` (English: `strings.xml` and the per-feature
  `strings_<feature>.xml`) with the Bengali translation of every string in `values-bn/`. The app
  ships only these two languages. No hard-coded strings in layouts or code.
- No duplication of logic that already exists (for example configuration parsing belongs in
  `tunnel/config`, tunnel state in `TunnelManager`).
- Tests come with the change: parser and model logic in `tunnel/src/test` (JUnit), UI flows in
  `ui/src/androidTest` when they can be automated.

## 2. Security review requirements

A security review is **required** (and the reviewer says so in the review) for any change to:
key handling, configuration parsing, the Go/JNI boundary, exported components or permissions in
`AndroidManifest.xml`, network code, root/`awg-quick` shell execution (engine only; the app does
not select that backend), authentication or tokens,
signing and release workflows, and dependencies.

- **Secrets**: nothing secret is committed, logged, put in crash reports or shown in screenshots:
  private keys, preshared keys, tokens, passwords, keystores, signing passwords. CI secrets are
  used only in the workflows and steps that need them, through `env:`, never on a command line.
- **Keys**: WireGuard private keys are generated and kept on the device. They are never sent to a
  server, written to shared storage, or included in logs or exported diagnostics.
- **Input validation**: configurations, intents, deep links and server responses are
  untrusted. Parse them with the existing validators (`Config.parse`, `Interface`, `Peer`,
  `InetNetwork`, `InetEndpoint`); reject out-of-range values with a `BadConfigException`, never by
  crashing later.
- **Android components**: no new `exported="true"` component, intent action or permission
  without a stated reason. The app exports only the launcher (`LaunchActivity`, also the tile
  long-press target), `QuickTileService` (behind `BIND_QUICK_SETTINGS_TILE`) and
  `BootShutdownReceiver` (system boot/shutdown broadcasts; with GoBackend it only starts the process). There is no exported receiver that
  controls tunnels (the old `SET_TUNNEL_UP/DOWN` intents and `CONTROL_TUNNELS` permission were
  removed); adding one back needs a security review. No `CAMERA` permission.
  `PendingIntent`s are immutable unless they must not be.
- **Root and shell**: commands run through `RootShell` with arguments that cannot be injected (no
  user text concatenated into shell commands).
- **Network**: HTTPS only, certificate validation never disabled, no `cleartextTrafficPermitted`.
  Backend calls use pinned certificates once the backend exists.
- **Storage**: app-private storage only. Backups stay disabled (`allowBackup="false"`).
- **Dependencies**: new libraries need a reason, an active upstream and a compatible licence
  (the app is Apache-2.0). Versions are exact, not ranges. Dependency review must pass.
- **Workflows**: least-privilege `permissions:` (default `contents: read`), actions pinned to a
  full commit SHA with the version in a comment, `persist-credentials: false` on checkout, no
  `pull_request_target` or `workflow_run` that runs untrusted code with secrets, and no
  `${{ }}` expressions of untrusted input inside `run:` (pass them through `env:`). zizmor must
  pass. See [docs/ci-cd/secrets-and-permissions.md](docs/ci-cd/secrets-and-permissions.md).

## 3. Go: native tunnel library (and Go services)

### libwg-go (this repository)

- `gofmt`, `go vet`, staticcheck and govulncheck pass: `scripts/ci/go-checks.sh` runs all of them
  with the pinned Go release, as CI does.
- Exported (`//export`) functions are the JNI contract with `GoBackend.java` and `jni.c`. A change
  to a signature changes all three files together, in one pull request.
- No Go panic may cross the cgo boundary: return an error code (negative `int32`) the Java side
  turns into a `BackendException`.
- Memory passed to C (`C.CString`) is freed by the side that the existing code documents as the
  owner. Do not keep Go pointers in C memory.
- Shared state (`tunnelHandles`) is accessed only as the existing code does; any new concurrent
  access needs a mutex and a comment saying which goroutines touch it.
- `go.mod`/`go.sum` stay tidy, and the Go release in the `Makefile` (`GO_VERSION` and its
  SHA-256 hashes) is updated deliberately, together with
  [docs/ci-cd/build-process.md](docs/ci-cd/build-process.md).
- Known findings in code inherited from upstream are excluded in `scripts/ci/go-checks.sh`, each
  with a reason. Do not add an exclusion for new code; fix the finding.

### Go services (backend repository)

- Context first: every request handler and blocking call takes a `context.Context` with a deadline,
  and respects cancellation.
- Errors are wrapped with `%w` and context; they are handled once (returned or logged, not both).
  No `panic` for expected failures.
- No global mutable state; dependencies are passed in (constructors), which keeps code testable.
- Every goroutine has an owner that waits for it or cancels it; no unbounded goroutine creation per
  request.
- `go test -race` runs in CI for all packages with tests.

## 4. API validation and error handling

- **Configuration format**: changes to accepted keys or values keep existing valid configurations
  working, and come with parser tests for valid and invalid input (`ConfigTest`,
  `BadConfigExceptionTest`).
- **JNI**: return values are checked on the Java side; negative values become a
  `BackendException` with a specific `Reason`.
- **Errors reach the user** as a translated message from `ErrorMessages`, not a stack trace or raw
  exception text. Errors are logged once, at the place that handles them.
- **Coroutines**: exceptions in `lifecycleScope`/`applicationScope` launches are caught where the
  user can be told; nothing fails silently.
- **Backend API (client side)**: requests time out; responses are validated before use (status code,
  shape, required fields); the error format agreed with the backend is mapped to specific user
  messages; `401` refreshes the token once and then signs the user out. Server-side, every input is
  validated at the boundary and errors use one documented shape with stable codes.

## 5. Data storage, queries and transaction safety

The app keeps the RouteVPN tunnel configuration as a file (`FileConfigStore`), settings and the
account session in DataStore, and the list of running tunnels for restore after a restart.

- Writes that replace existing data must not leave a half-written file if the app is killed:
  write to a temporary file and rename it (or use `AtomicFile`) in new code.
- Changes to a stored format read the previous format, or migrate it once with a version marker;
  a failed migration keeps the old data instead of deleting it.
- File and preference I/O runs off the main thread (`Dispatchers.IO`).
- Renames and deletes check their result and report failures (as `FileConfigStore.rename` does).

For SQL databases (backend repository): parameterised queries only, never string-built SQL;
multi-statement changes in one transaction with a rollback on error; migrations are versioned,
reviewed, backward compatible with the running release (expand, then contract) and tested on a copy
of production-sized data; queries on large tables use an index and are checked with `EXPLAIN`.

## 6. Concurrency and race conditions

- Tunnel state changes go through `TunnelManager` (main-dispatcher coroutines). Do not change tunnel
  state from another thread or bypass it.
- UI updates happen on the main thread; blocking work (file I/O, root shell, network, backend calls)
  never does.
- Shared mutable state in Java uses the existing lock objects (`RootShell`, `ToolsInstaller`,
  `InetEndpoint`) or is confined to one thread. New locks are documented with what they protect.
- No `GlobalScope`. Coroutines belong to a lifecycle (`lifecycleScope`, `viewModelScope`) or to the
  application scope for work that must outlive a screen.
- Broadcast receivers and the Quick Settings tile finish quickly or use `goAsync()`.
- Go: no data races (`go test -race` for code with tests); channels used with `signal.Notify` are
  buffered; goroutines are not leaked.

## 7. Performance and resource usage

- Nothing slow on the main thread (StrictMode-clean in debug builds); no work in `onCreate` that
  can be deferred.
- No polling or wake locks while the tunnel is idle; background work uses the platform scheduler.
  Battery use matters for an always-on VPN.
- Streams, cursors, sockets and file descriptors are closed (`use {}` / try-with-resources). The tun
  file descriptor handed to Go is owned by exactly one side.
- APK size: new dependencies and assets are justified; release builds stay minified and
  resource-shrunk. Check the size of `ui-debug.apk` in the CI artifact for large changes.
- Large changes to the data path (Go) come with a throughput or latency measurement.

## 8. Logging and monitoring

- Use `Log` with the class tag pattern already in use (`"AmneziaWG/" + ClassName`), at the right
  level: `d` for debugging, `i` for state changes, `w`/`e` for failures.
- Never log keys, tokens, passwords, full configurations, endpoints together with user identity, or
  personal data. Log a tunnel by name, not by content.
- Logs that users export through the in-app log viewer are reviewed as if they were public.
- Errors include enough context to act on (what failed, which tunnel), but not secrets.
- CI logs: no `set -x` in steps that handle secrets; no secrets echoed; failures use
  `::error::` with an actionable message.

## 9. Backward compatibility

- Android 5.0 (API 21) remains supported (`minSdk 21`). New platform APIs are guarded by
  `Build.VERSION.SDK_INT` checks or AndroidX equivalents; the emulator workflow covers API 21–34.
- An update must keep the RouteVPN tunnel, the session, settings and running state. Test an
  upgrade from the last release when stored data or tunnel start-up changes.
- The application ID `io.routedns.awg` and the signing key must not change. Exported entry
  points (launcher, tile) keep their names.
- `versionCode` only goes up; a release never reuses one (the release workflow enforces this).
- Configurations the RouteVPN API sent to older versions keep parsing; new configuration keys are
  optional. On start the app deletes every tunnel except the RouteVPN-owned "RouteVPN" tunnel
  (tunnels imported in versions with the classic screens); the RouteVPN tunnel, settings and
  session survive an update.

## 10. Production readiness

A pull request is ready to merge when:

- [ ] All required CI checks pass and at least one maintainer approved it.
- [ ] Every review conversation is resolved.
- [ ] Tests cover the new or changed behaviour, or the description explains why they cannot.
- [ ] User-visible changes are in `CHANGELOG.md` under `## [Unreleased]`.
- [ ] Documentation is updated (`README.md`, `docs/`), including CI/CD docs for workflow changes.
- [ ] The change works on a real device or emulator for tunnel, UI or permission changes.
- [ ] Security-relevant changes have had a security review (section 2).
- [ ] The rollback path is known (the template's "Rollback Considerations").
- [ ] No release, signing or Google Play setting is changed without a maintainer agreeing in the
      pull request.
