# Third-party skills

The skills below are copied **unmodified** from Google's official Android skills repository. Each
file's SHA-256 was checked against the source at the commit below when it was vendored.

| | |
|---|---|
| Source | https://github.com/android/skills |
| Commit | `3b5552aefa4cdf0fe5996a002ff4dea7f0e14fe9` (2026-12-08) |
| Licence | Apache License 2.0 — full text in [`LICENSE-android-skills.txt`](LICENSE-android-skills.txt) |
| Copyright | Google LLC / The Android Open Source Project |

| Skill (folder) | Path in source repo | Why it is here |
|---|---|---|
| `android-jni-security` | `security/android-jni-security` | Reviewing the libwg-go JNI bridge (`jni.c`, `org.amnezia.awg.GoBackend`) |
| `android-intent-security` | `security/android-intent-security` | Exported receivers/services (`TunnelManager$IntentReceiver`, tile, VpnService) |
| `android-permissions-security` | `security/android-permissions-security` | Custom `CONTROL_TUNNELS` permission, runtime permissions (camera, notifications) |
| `anr-audit-and-fix` | `performance/anr-audit-and-fix` | Blocking backend calls, receivers, start-up |
| `android-profiler` | `profilers/android-profiler` | Perfetto traces for CPU, memory, battery |
| `r8-analyzer` | `performance/r8-analyzer` | Keep rules in the minified release build (JNI) |
| `testing-setup` | `testing/testing-setup` | Unit, instrumented and Compose UI test setup |
| `migrate-xml-views-to-jetpack-compose` | `jetpack-compose/migration/migrate-xml-views-to-jetpack-compose` | Adding Compose/Material 3 to the XML + data-binding app |
| `agp-9-upgrade` | `build-system/agp/agp-9-upgrade` | Future move from AGP 8.13 to AGP 9 |

Notes from the review:

- `android-profiler/references/perfetto/bin/trace_processor` is Perfetto's official launcher. When
  run, it downloads a pinned `trace_processor_shell` v59.1 from `commondatastorage.googleapis.com`
  and verifies its SHA-256 before use. Nothing runs unless an agent or person runs it.
- The `license: Complete terms in LICENSE.txt` line in each vendored `SKILL.md` refers to the source
  repository's `LICENSE.txt`, kept here as `LICENSE-android-skills.txt`.
- `r8-analyzer/scripts/*.py` work offline on local R8 output and make no network calls.
- To update: re-clone the source repository, review the diff, copy the folders again, update the
  commit above. Do not edit vendored files in place; put project-specific guidance in the
  RouteVPN skills instead.

## RouteVPN skills (this repository, same licence as the app)

`amneziawg-engine`, `vpn-lifecycle`, `secure-config-storage`, `tunnel-testing`,
`routevpn-architecture`, `routevpn-build-release`.
