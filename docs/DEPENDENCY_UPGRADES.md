# Dependency upgrade notes (hardening PR)

## Applied in this PR

| Library | From | To | Why |
| --- | --- | --- | --- |
| OkHttp | `5.0.0-alpha.10` | *(unchanged)* | See skipped |
| Coil | `2.5.0` | `2.7.0` | Patch/minor within Coil 2.x |
| kotlinx-coroutines | `1.9.0` | `1.10.2` | Minor within 1.10 line |
| Koin | `4.0.0` | *(unchanged)* | See skipped |

## Intentionally skipped (with reasons)

| Library | Candidate | Why skipped |
| --- | --- | --- |
| OkHttp | `5.0.0` / `5.5.1` stable | Stable 5.x ships Kotlin **2.2** metadata (project is Kotlin **2.0.20**). `okhttp-android` 5.5.x also wants **compileSdk 37** + **AGP ≥ 8.9.1**. Bump together with the Kotlin/AGP toolchain. |
| Koin | `4.2.2` | Pulls `androidx.activity` 1.12.x → needs compileSdk 36 + AGP 8.9.1. |
| Kotlin / KSP / Compose compiler | 2.1+/2.2+ | Toolchain change; coordinate with OkHttp stable. |
| Android Gradle Plugin | 8.9 / 9.x | Major; separate Dependabot PRs already exist. |
| Compose BOM / Material3 | newer BOM, leave alpha11 | Expressive wavy indicators still need Material3 **1.4.0-alpha11** against the current BOM. |
| Accompanist | newer / remove | Deprecated APIs; migration is a dedicated UI PR. |
| Room | 2.7+/2.8+ | Schema/KSP risk; no functional need in this PR. |
| kotlinx-datetime | 0.7.x | Package/API moves; not required here. |
| kotlinx-serialization | 1.8+/1.9 | Wants a newer Kotlin. |
| Coil | 3.x | Major rewrite (coil-compose artifact split). |
| MMKV | 2.x | Comment in catalog: pin **1.3.x for 32-bit**. |
| youtubedl-android | newer | Couples to vendored native/ffmpeg payloads. |
| AndroidX Core/Lifecycle/Navigation large jumps | 1.19 / 2.11 / 2.10 | Often pull compileSdk/AGP floors; defer with toolchain. |

## Native binaries

See [NATIVE_BINARIES.md](NATIVE_BINARIES.md). Not moved in this PR.
